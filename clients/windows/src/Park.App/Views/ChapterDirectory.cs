using Park.Core.Configuration;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Park.App.Theme;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class ChapterDirectory
{
    internal static async Task ChooseAsync(MainWindow window, WorkDetail detail, bool download, bool descending, Func<Task> refresh)
    {
        var list = new ListView
        {
            SelectionMode = ListViewSelectionMode.Multiple,
            IsMultiSelectCheckBoxEnabled = true,
            DisplayMemberPath = nameof(ChapterInfo.Title),
            ItemsSource = descending ? detail.EffectiveChapters.Reverse().ToArray() : detail.EffectiveChapters,
            MinHeight = 96,
            MaxHeight = 340
        };
        if (detail.EffectiveChapters.Count == 1) list.SelectedIndex = 0;
        var status = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var selectAll = ParkKit.TonalButton(L.Tr("全选"), onClick: () =>
        {
            if (list.SelectedItems.Count == list.Items.Count) list.SelectedItems.Clear();
            else list.SelectAll();
        });
        var action = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch };
        foreach (var key in new[] { "标为已读", "标为未读", "之前的章节标为已读" }) action.Items.Add(L.Tr(key));
        action.SelectedIndex = 0;
        var body = new StackPanel { Spacing = 8 };
        body.Children.Add(selectAll);
        body.Children.Add(list);
        if (!download) body.Children.Add(action);
        var linePicker = new ComboBox
        {
            Header = L.Tr("选择下载线路"), HorizontalAlignment = HorizontalAlignment.Stretch,
            Visibility = Visibility.Collapsed
        };
        Park.Native.Bindings.VideoLines? grant = null;
        void ResetLines()
        {
            grant?.Dispose();
            grant = null;
            linePicker.Visibility = Visibility.Collapsed;
        }
        body.Children.Add(linePicker);
        body.Children.Add(status);
        var dialog = new ContentDialog
        {
            XamlRoot = window.Content.XamlRoot, Title = L.Tr("管理章节"), Content = body,
            PrimaryButtonText = L.Tr(download ? "开始下载" : "确定"), CloseButtonText = L.Tr("取消")
        };
        AutomationProperties.SetName(list, L.Tr("管理章节"));
        bool busy = false;
        void UpdateSelection()
        {
            bool earlier = !download && action.SelectedIndex == 2;
            var blocked = !download && AppSettings.Instance.Incognito;
            if (blocked) status.Text = L.Tr("无痕模式下无法更改已读状态");
            dialog.IsPrimaryButtonEnabled = !busy && !blocked && list.SelectedItems.Count > 0 &&
                (!earlier || list.SelectedItems.Count == 1 && ((ChapterInfo)list.SelectedItems[0]).Id != detail.EffectiveChapters[0].Id);
            var title = L.Tr(list.SelectedItems.Count == list.Items.Count ? "取消全选" : "全选");
            selectAll.Content = title;
            AutomationProperties.SetName(selectAll, title);
        }
        list.SelectionChanged += (_, _) => { ResetLines(); UpdateSelection(); };
        action.SelectionChanged += (_, _) => UpdateSelection();
        dialog.Closing += (_, args) => { if (busy) args.Cancel = true; };
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            var pending = args.GetDeferral();
            busy = true; list.IsEnabled = action.IsEnabled = selectAll.IsEnabled = false; UpdateSelection();
            try
            {
                var ids = list.SelectedItems.Cast<ChapterInfo>().Select(ch => ch.Id).ToHashSet(StringComparer.Ordinal);
                var chosen = detail.EffectiveChapters.Where(ch => ids.Contains(ch.Id)).ToList();
                if (download)
                {
                    if (detail.Item.MediaKind == "video" && chosen.Count > 0)
                    {
                        if (grant == null)
                        {
                            grant = await AppHost.Instance.Sources.DownloadLinesAsync(detail.Item, chosen[0], CancellationToken.None);
                            var options = grant.Options();
                            if (options.Length == 0) throw new InvalidDataException();
                            linePicker.ItemsSource = options.Select(line => line.Label).ToArray();
                            linePicker.SelectedIndex = Math.Max(0, Array.FindIndex(options, line => line.Preferred));
                            if (options.Length > 1)
                            {
                                status.Text = "";
                                linePicker.Visibility = Visibility.Visible;
                                args.Cancel = true;
                                return;
                            }
                        }
                        await AppHost.Instance.Downloads.EnqueueNativeAsync(detail.Item, chosen, grant, (uint)linePicker.SelectedIndex);
                    }
                    else if (detail.Item.MediaKind == "novel")
                        await AppHost.Instance.Downloads.EnqueueNativeAsync(detail.Item,chosen);
                    else foreach (var ch in chosen)
                    {
                        await AppHost.Instance.Downloads.EnqueueAsync(detail.Item, ch.Id, ch.Title);
                        list.SelectedItems.Remove(ch);
                    }
                }
                else
                {
                    if (action.SelectedIndex == 2) chosen = detail.EffectiveChapters.TakeWhile(ch => !ids.Contains(ch.Id)).ToList();
                    await AppHost.Instance.Library.MarkChaptersReadAsync(detail.Item, chosen, action.SelectedIndex != 1);
                }
                await refresh();
            }
            catch (Exception)
            {
                args.Cancel = true;
                ResetLines();
                status.Text = L.Tr(!download && AppSettings.Instance.Incognito ? "无痕模式下无法更改已读状态" : "操作失败，请重试");
            }
            finally
            {
                busy = false; list.IsEnabled = action.IsEnabled = selectAll.IsEnabled = true; UpdateSelection(); pending.Complete();
            }
        };
        UpdateSelection();
        try { await dialog.ShowAsync(); }
        finally { ResetLines(); }
    }
}
