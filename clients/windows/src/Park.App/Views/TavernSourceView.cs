using System.Text.Json;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;
using Park.Native.Bindings;

namespace Park.App.Views;

internal static class TavernSourceView
{
    internal static Button Entry(WorkItem item, MainWindow window)
    {
        var label = item.RawJson["tavernKind"]?.ToString() == "lorebook" ? "查看世界书" : "角色卡";
        var button = ParkKit.PrimaryButton(L.Tr(label));
        button.Click += async (_, _) =>
        {
            if (!button.IsEnabled || button.XamlRoot is not { } root) return;
            button.IsEnabled = false;
            using var lifetime = new CancellationTokenSource();
            void Leave(object sender, RoutedEventArgs args) => lifetime.Cancel();
            button.Unloaded += Leave;
            try
            {
                using var asset = await AppHost.Instance.Sources.NativeOperationAsync(item.Source, (service, request) =>
                {
                    using var store = ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
                    return service.TavernResource(store, item.Source, item.Id, item.RawJson.ToJsonString(), request);
                }, lifetime.Token);
                lifetime.Token.ThrowIfCancellationRequested();
                if (window.OwnsActivePage(button)) await Preview(asset, item.Title, window, root, lifetime.Token);
            }
            catch (Exception) when (lifetime.IsCancellationRequested) { }
            catch
            {
                if (window.OwnsActivePage(button))
                    await new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("酒馆资源加载失败"),
                        CloseButtonText = L.Tr("确定") }.ShowAsync();
            }
            finally
            {
                button.Unloaded -= Leave;
                button.IsEnabled = true;
            }
        };
        return button;
    }

    private static async Task Preview(SourceTavernResource asset, string title,
        MainWindow window, XamlRoot root, CancellationToken ct)
    {
        var db = AppHost.Instance.Library.Database;
        bool character = asset.Kind() == "character";
        using var doc = await Task.Run(() => JsonDocument.Parse(asset.Content()), ct);
        ct.ThrowIfCancellationRequested();
        var fields = doc.RootElement;
        if (fields.TryGetProperty("data", out var inner) && inner.ValueKind == JsonValueKind.Object) fields = inner;
        var pane = new StackPanel { Spacing = 10 };
        var actions = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var status = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var saved = asset.Saved();
        var save = ParkKit.TonalButton(L.Tr(saved ? "已保存" : "保存"));
        save.IsEnabled = !saved;
        actions.Children.Add(save);
        pane.Children.Add(actions);
        pane.Children.Add(status);
        bool busy = false;
        async Task Save(Button source, string? bookTitle)
        {
            if (busy) return;
            busy = true;
            source.IsEnabled = false;
            try
            {
                await db.SaveTavernAssetAsync(asset, bookTitle, ct);
                save.IsEnabled = source.IsEnabled = false;
                ParkKit.SetTonalButtonLabel(save, L.Tr("已保存"));
                status.Text = L.Tr(bookTitle == null ? "已保存" : "已导入关联资源");
            }
            catch { source.IsEnabled = true; status.Text = L.Tr("保存失败，请重试"); }
            finally { busy = false; }
        }
        save.Click += async (_, _) => await Save(save, null);
        var greeting = new ComboBox { Header = L.Tr("选择开场白"), HorizontalAlignment = HorizontalAlignment.Stretch };
        if (character)
        {
            if (fields.TryGetProperty("first_mes", out var first) && first.ValueKind == JsonValueKind.String &&
                !string.IsNullOrWhiteSpace(first.GetString())) greeting.Items.Add(first.GetString());
            if (fields.TryGetProperty("alternate_greetings", out var alternatives) && alternatives.ValueKind == JsonValueKind.Array)
                foreach (var entry in alternatives.EnumerateArray())
                    if (entry.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(entry.GetString()))
                        greeting.Items.Add(entry.GetString());
            if (greeting.Items.Count > 1) { greeting.SelectedIndex = 0; pane.Children.Add(greeting); }
            TavernCharacterView.AddFields(pane, fields);
            if (fields.TryGetProperty("character_book", out var book) && book.ValueKind == JsonValueKind.Object &&
                TavernBookLine.Read(book.GetRawText()).Length > 0)
            {
                var related = ParkKit.TonalButton(L.Tr("导入世界书词条"));
                related.Click += async (_, _) => await Save(related, L.Tr("世界书"));
                actions.Children.Add(related);
            }
            if (AppSettings.Instance.Incognito) status.Text = L.Tr("无痕模式下此会话不会保存。");
        }
        else
        {
            var rows = TavernBookLine.Read(fields.GetRawText());
            var list = new ListView { ItemsSource = rows, DisplayMemberPath = nameof(TavernBookLine.Label), MaxHeight = 180 };
            var body = new TextBlock { IsTextSelectionEnabled = true, TextWrapping = TextWrapping.Wrap };
            list.SelectionChanged += (_, _) => body.Text = (list.SelectedItem as TavernBookLine)?.Text ?? "";
            if (rows.Length > 0) list.SelectedIndex = 0;
            pane.Children.Add(list);
            pane.Children.Add(body);
        }
        var dialog = new ContentDialog
        {
            XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = title, Content = new ScrollViewer { Content = pane, MaxHeight = 400 },
            PrimaryButtonText = character ? L.Tr("新建会话") : "", CloseButtonText = L.Tr("完成"),
        };
        dialog.Closing += (_, args) => args.Cancel = busy && !ct.IsCancellationRequested;
        using var registration = ct.Register(() => dialog.DispatcherQueue.TryEnqueue(dialog.Hide));
        if (await dialog.ShowAsync() != ContentDialogResult.Primary || !character) return;
        ct.ThrowIfCancellationRequested();
        using var chat = await db.StartChatAsync(asset, (uint)Math.Max(0, greeting.SelectedIndex), ct);
        ct.ThrowIfCancellationRequested();
        await TavernSessionView.ShowAsync(db, chat, title, window, root, ct);
    }
}
