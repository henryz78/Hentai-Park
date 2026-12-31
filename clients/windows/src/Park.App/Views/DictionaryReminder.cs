using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;

namespace Park.App.Views;

internal sealed class DictionaryReminder : ContentControl
{
    private static readonly HashSet<string> Deferred = new(StringComparer.Ordinal);
    private static event Action? DeferredChanged;
    private readonly MainWindow window;
    private readonly string site;
    private readonly string locale;
    private readonly string caption;
    private readonly Func<CancellationToken, Task<bool>> refreshLabels;
    private CancellationTokenSource? lifetime;
    private ContentDialog? prompt;
    private bool missing;
    private bool installing;

    public DictionaryReminder(MainWindow window, string site, bool installed, Func<CancellationToken, Task<bool>> refreshLabels)
    {
        this.window = window;
        this.site = site;
        this.refreshLabels = refreshLabels;
        locale = L.CurrentLocale;
        var name = AppHost.Instance.Sources.GetSource(site)?.Manifest.Name ?? site;
        caption = name + " · " + DictionarySettings.LanguageName(locale);
        var firstLoad = true;
        Visibility = Visibility.Collapsed;
        Loaded += async (_, _) =>
        {
            IsEnabled = true;
            lifetime = new();
            DeferredChanged += UpdatePrompt;
            DictionarySettings.PackChanged += OnPackChanged;
            AppSettings.Instance.Changed += OnSettingsChanged;
            window.Activated += OnActivated;
            window.ActiveTabChanged += UpdatePrompt;
            window.GateChanged += UpdatePrompt;
            // Reuse the initial tag lookup. A retained page may have missed changes while unloaded.
            if (firstLoad)
            {
                firstLoad = false;
                missing = !installed;
                DispatcherQueue.TryEnqueue(UpdatePrompt);
            }
            else await RefreshAsync();
        };
        Unloaded += (_, _) =>
        {
            DeferredChanged -= UpdatePrompt;
            DictionarySettings.PackChanged -= OnPackChanged;
            AppSettings.Instance.Changed -= OnSettingsChanged;
            window.Activated -= OnActivated;
            window.ActiveTabChanged -= UpdatePrompt;
            window.GateChanged -= UpdatePrompt;
            lifetime?.Cancel();
            lifetime?.Dispose();
            lifetime = null;
            missing = installing = false;
            Dismiss();
        };
    }

    private void OnActivated(object sender, WindowActivatedEventArgs args)
    {
        if (args.WindowActivationState != WindowActivationState.Deactivated) UpdatePrompt();
    }

    private void OnSettingsChanged(SettingsDomain domain, string key)
    {
        if (key is "tagDownloadReminders" or "tagDownloadIgnoredSources")
            DispatcherQueue.TryEnqueue(UpdatePrompt);
    }

    private void OnPackChanged(string source, string language)
    {
        if (site == source && locale == language) DispatcherQueue.TryEnqueue(async () => await RefreshAsync());
    }

    private async Task RefreshAsync()
    {
        if (lifetime is not { } owner) return;
        var token = owner.Token;
        try
        {
            var installed = await refreshLabels(token);
            if (token.IsCancellationRequested) return;
            missing = !installed;
            UpdatePrompt();
        }
        catch (Exception) { if (!token.IsCancellationRequested) ShowRetry(); }
    }

    private void Dismiss()
    {
        var dialog = prompt;
        prompt = null;
        if (dialog?.IsLoaded == true && !window.IsGated) dialog.Hide();
    }

    private Button More()
    {
        var menu = new MenuFlyout();
        void Choice(string title, Action choose)
        {
            var item = new MenuFlyoutItem { Text = L.Tr(title) };
            item.Click += (_, _) => { choose(); UpdatePrompt(); };
            menu.Items.Add(item);
        }
        Choice("本站不再提醒", () => AppSettings.Instance.IgnoreDictionaryReminder(site));
        Choice("所有站点不再提醒", () => AppSettings.Instance.TagDownloadReminders = false);
        return new Button { Content = L.Tr("更多"), Flyout = menu };
    }

    private void Later()
    {
        Deferred.Add(site);
        DeferredChanged?.Invoke();
    }

    private bool EnabledForSite => !Deferred.Contains(site) && AppSettings.Instance.ShouldRemindAboutDictionary(site);

    private async void UpdatePrompt()
    {
        if (!missing || !EnabledForSite || !window.OwnsActivePage(this) || locale != L.CurrentLocale)
        {
            Dismiss();
            Visibility = Visibility.Collapsed;
            return;
        }
        if (!window.IsActiveWindow || prompt != null || installing || Visibility == Visibility.Visible || lifetime is not { } owner) return;
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, RequestedTheme = ParkTheme.DialogTheme,
            Title = L.Tr("下载标签翻译词库"),
            Content = new StackPanel
            {
                Spacing = 12,
                Children =
                {
                    new TextBlock { Text = caption, TextWrapping = TextWrapping.Wrap },
                    new TextBlock { Text = L.Tr("仅下载本站当前语言的标签词库；可在“搜索与翻译”的“翻译包管理”中选择站点和语言，下载或删除词包。"), TextWrapping = TextWrapping.Wrap },
                    More(),
                },
            },
            PrimaryButtonText = L.Tr("立即下载"),
            CloseButtonText = L.Tr("稍后"),
            DefaultButton = ContentDialogButton.Close,
        };
        prompt = dialog;
        ContentDialogResult? result;
        try
        {
            result = await window.ShowPromptAsync(dialog, () => prompt == dialog && missing &&
                EnabledForSite && window.OwnsActivePage(this) && locale == L.CurrentLocale, owner.Token);
        }
        catch (OperationCanceledException) when (owner.IsCancellationRequested) { return; }
        catch (Exception)
        {
            // Preserve a usable action if WinUI cannot present a dialog.
            if (prompt == dialog) { prompt = null; ShowInline(false); }
            return;
        }
        // A tab switch, lock or navigation hides the dialog without deferring the site.
        if (prompt != dialog || owner != lifetime) return;
        prompt = null;
        if (result == null) return;
        if (result == ContentDialogResult.Primary) await InstallAsync();
        else Later();
    }

    private async Task InstallAsync()
    {
        if (lifetime is not { } owner || installing || !window.OwnsActivePage(this)) return;
        installing = true;
        IsEnabled = false;
        try
        {
            await DictionarySettings.InstallOffered(site, locale, owner.Token);
            if (owner == lifetime && window.OwnsActivePage(this)) window.ShowToast(L.Tr("翻译包已安装"));
        }
        catch (Exception) { if (owner == lifetime) ShowRetry(); }
        finally
        {
            if (owner == lifetime) { installing = false; IsEnabled = true; }
        }
    }

    private void ShowRetry()
    {
        if (!EnabledForSite) return;
        ShowInline(true);
        if (window.OwnsActivePage(this)) StartBringIntoView();
    }

    private void ShowInline(bool retry)
    {
        var action = new Button { Content = L.Tr(retry ? "重试" : "立即下载") };
        action.Click += async (_, _) =>
        {
            if (!retry) await InstallAsync();
            else window.NavigatePrimary(() =>
            {
                var panel = new StackPanel { Spacing = 12, Padding = new Thickness(24) };
                panel.Children.Add(new TextBlock { Text = L.Tr("翻译包管理"), FontSize = 22, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold });
                panel.Children.Add(new DictionarySettings(site, locale));
                return new ScrollViewer { Content = panel };
            }, true);
        };
        var later = new Button { Content = L.Tr("稍后") };
        later.Click += (_, _) => Later();
        Content = new StackPanel
        {
            Spacing = 4,
            Children =
            {
                new TextBlock { Text = L.Tr(retry ? "翻译包安装失败，请重试" : "下载标签翻译词库"), TextWrapping = TextWrapping.Wrap },
                new TextBlock { Text = caption, TextWrapping = TextWrapping.Wrap },
                new Controls.FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 4, Children = { action, later, More() } },
            },
        };
        Visibility = Visibility.Visible;
    }
}
