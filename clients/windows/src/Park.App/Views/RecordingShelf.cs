using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Library;
using Park.Native;
using Windows.Media.Core;

namespace Park.App.Views;
internal static class RecordingShelf
{
    sealed record Part(uint Number,string Label);
    internal static Button Entry(MainWindow owner)
    {
        var button=ParkKit.TonalButton(L.Tr("录制分卷"));Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(button,L.Tr("录制分卷"));
        CancellationTokenSource? open=null;button.Unloaded+=(_,_)=>open?.Cancel();
        button.Click+=async(_,_)=>{if(open!=null||button.XamlRoot is not {} root)return;
            using var cts=new CancellationTokenSource();open=cts;
            try{await Browse(owner,root,cts.Token);}
            catch(OperationCanceledException)when(cts.IsCancellationRequested){}
            finally{open=null;}
        };return button;
    }

    internal static string Duration(TimeSpan time) => $"{(long)time.TotalHours}:{time.Minutes:00}:{time.Seconds:00}";

    static string Summary(RecordingRow row){
        string stage=row.Unavailable?"无法读取录制文件":row.Status switch{"finished"=>"录制已完成","interrupted"=>"录制已中断，已保存已有内容",
            "recording"=>"正在录制","stopping"=>"正在结束录制",_=>"录制失败，已保存已有内容"};
        return string.Join(" · ",new[]{L.Tr(stage),row.Started,row.Source+" / "+row.Work,double.IsFinite(row.Seconds)&&row.Seconds>=0&&row.Seconds<TimeSpan.MaxValue.TotalSeconds?Duration(TimeSpan.FromSeconds(row.Seconds)):"",row.Bytes+" B"}.Where(v=>v.Length>0));
    }
    static async Task Browse(MainWindow owner,XamlRoot root,CancellationToken ct){
        var db=AppHost.Instance.Library.Database;string? selected=null;string? hint=null;uint? lastPart=null;
        // Volume positions belong to this shelf, never to the live stream's history.
        var positions = new Dictionary<(string Id, uint Part), TimeSpan>();
        var history = AppSettings.Instance.BeginPlaybackHistory();
        while(!ct.IsCancellationRequested){
            RecordingRow[] list;try{list=await db.RecordingsAsync(ct);}catch(OperationCanceledException)when(ct.IsCancellationRequested){return;}
            catch{list=[];hint=L.Tr("无法读取录制文件");}
            ct.ThrowIfCancellationRequested();
            var rows=new ListView{ItemsSource=list,DisplayMemberPath=nameof(RecordingRow.Title),MaxHeight=210,SelectionMode=ListViewSelectionMode.Single};
            var parts=new ListView{Header=L.Tr("录制分卷"),DisplayMemberPath=nameof(Part.Label),SelectionMode=ListViewSelectionMode.Single,MaxHeight=112};
            var message=new TextBlock{Text=hint??(list.Length==0?L.Tr("没有结果"):""),TextWrapping=TextWrapping.Wrap};
            var metadata=new TextBlock{TextWrapping=TextWrapping.Wrap};
            var panel=new StackPanel{Spacing=7};panel.Children.Add(rows);panel.Children.Add(metadata);panel.Children.Add(parts);
            AutomationProperties.SetName(rows, L.Tr("下载与录制"));
            AutomationProperties.SetName(parts, L.Tr("录制分卷"));
            AutomationProperties.SetLiveSetting(message, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
            var refresh = ParkKit.TonalButton(L.Tr("刷新"));
            var stop = ParkKit.TonalButton(L.Tr("停止录制"));
            var remove = new MenuFlyoutItem { Text = L.Tr("删除录制") };
            var more = ParkKit.TonalButton(L.Tr("更多"), "\uE712");
            AutomationProperties.SetName(more, L.Tr("更多"));
            more.Flyout = new MenuFlyout { Items = { remove } };
            panel.Children.Add(new FlowWrapPanel { Children = { refresh, more, stop } });
            panel.Children.Add(message);
            var dlg = new ContentDialog
            {
                XamlRoot = root, Title = L.Tr("录制分卷"), Content = panel,
                PrimaryButtonText = L.Tr("播放"),
                CloseButtonText = L.Tr("返回"), DefaultButton = ContentDialogButton.Close
            };
            bool stopRequested = false, deleteRequested = false, refreshing = false, closing = false;
            dlg.Closing += (_, _) => closing = true;
            stop.Click += (_, _) => { stopRequested = true; dlg.Hide(); };
            remove.Click += (_, _) => { deleteRequested = true; dlg.Hide(); };

            void UpdateActions()
            {
                var row = rows.SelectedItem as RecordingRow;
                bool running = row != null && AppHost.Instance.LiveCaptures.IsActive(row.Id);
                stop.Visibility = running ? Visibility.Visible : Visibility.Collapsed;
                stop.IsEnabled = running && !refreshing && row?.Status != "stopping";
                parts.IsEnabled = !running && row?.CanPlay == true;
                dlg.IsPrimaryButtonEnabled = !refreshing && parts.IsEnabled && parts.SelectedItem != null;
                more.IsEnabled = remove.IsEnabled = !refreshing && !running && row?.CanDelete == true;
            }

            void RevealSelection()
            {
                if (rows.SelectedItem != null) rows.ScrollIntoView(rows.SelectedItem);
                if (parts.SelectedItem != null) parts.ScrollIntoView(parts.SelectedItem);
            }

            void Rebind()
            {
                var row = rows.SelectedItem as RecordingRow;
                metadata.Text = row == null ? "" : Summary(row);
                var options = (row?.Volumes ?? []).Select(i => new Part(i, (i + 1L).ToString())).ToArray();
                parts.ItemsSource = options;
                parts.SelectedItem = row?.Id == selected && lastPart.HasValue
                    ? options.FirstOrDefault(x => x.Number == lastPart)
                    : options.FirstOrDefault();
                UpdateActions();
                if (parts.IsLoaded && parts.SelectedItem != null) parts.ScrollIntoView(parts.SelectedItem);
            }

            void ClearSelectionWarning()
            {
                if (!refreshing && message.Text == L.Tr("内容不存在或已被删除")) message.Text = "";
            }
            parts.SelectionChanged += (_, _) => { ClearSelectionWarning(); UpdateActions(); };
            rows.SelectionChanged += (_, _) => { ClearSelectionWarning(); Rebind(); };
            rows.SelectedItem = selected == null ? list.FirstOrDefault() : list.FirstOrDefault(r => r.Id == selected);
            if (rows.SelectedItem == null) Rebind();
            dlg.Opened += (_, _) => RevealSelection();
            refresh.Click += async (_, _) =>
            {
                if (refreshing || closing) return;
                refreshing = true;
                UpdateActions();
                message.Text = L.Tr("加载中…");
                try
                {
                    var updated = await db.RecordingsAsync(ct);
                    if (closing || ct.IsCancellationRequested) return;
                    // Respect changes made while waiting and never silently target a different recording.
                    selected = (rows.SelectedItem as RecordingRow)?.Id;
                    lastPart = (parts.SelectedItem as Part)?.Number;
                    rows.ItemsSource = updated;
                    rows.SelectedItem = selected == null ? updated.FirstOrDefault() : updated.FirstOrDefault(r => r.Id == selected);
                    if (rows.SelectedItem == null) Rebind();
                    message.Text = updated.Length == 0 ? L.Tr("没有结果") :
                        rows.SelectedItem == null || (lastPart.HasValue && parts.IsEnabled && parts.SelectedItem == null)
                            ? L.Tr("内容不存在或已被删除") : "";
                    RevealSelection();
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
                catch { if (!closing) message.Text = L.Tr("刷新失败，请重试"); }
                finally
                {
                    refreshing = false;
                    if (!closing && !ct.IsCancellationRequested) UpdateActions();
                }
            };
            using(var registration=ct.Register(()=>dlg.DispatcherQueue.TryEnqueue(()=>dlg.Hide()))){
                var action=await dlg.ShowAsync();ct.ThrowIfCancellationRequested();
                if((!stopRequested&&!deleteRequested&&action==ContentDialogResult.None)||rows.SelectedItem is not RecordingRow target)return;
                selected=target.Id;lastPart=(parts.SelectedItem as Part)?.Number;hint=null;
                if(action==ContentDialogResult.Primary&&target.CanPlay&&lastPart.HasValue){
                    try
                    {
                        var key = (target.Id, lastPart.Value);
                        var resume = AppSettings.Instance.MaySavePlayback(history) ? positions.GetValueOrDefault(key) : TimeSpan.Zero;
                        var position = await Play(owner,root,target,lastPart.Value,resume,ct);
                        if (AppSettings.Instance.MaySavePlayback(history)) positions[key] = position;
                    }catch(OperationCanceledException)when(ct.IsCancellationRequested){return;}catch{hint=L.Tr("无法读取录制文件");}
                }else if(stopRequested&&AppHost.Instance.LiveCaptures.IsActive(target.Id)){
                    try{await AppHost.Instance.LiveCaptures.StopAsync(target.Id);}catch{hint=L.Tr("录制失败，已保存已有内容");}
                }else if(deleteRequested&&target.CanDelete&&!AppHost.Instance.LiveCaptures.IsActive(target.Id)){
                    var confirm=new ContentDialog{XamlRoot=root,Title=L.Tr("删除录制"),Content=target.Title+"\n"+L.Tr("删除这次录制及其全部文件？"),PrimaryButtonText=L.Tr("删除"),CloseButtonText=L.Tr("取消"),DefaultButton=ContentDialogButton.Close};
                    using var cancel=ct.Register(()=>confirm.DispatcherQueue.TryEnqueue(()=>confirm.Hide()));
                    if(await confirm.ShowAsync()!=ContentDialogResult.Primary)continue;
                    ct.ThrowIfCancellationRequested();try{await db.RemoveRecordingAsync(target,ct);selected=null;lastPart=null;}
                    catch(OperationCanceledException)when(ct.IsCancellationRequested){return;}catch{hint=L.Tr("删除失败，请重试");}
                }
            }
        }
    }
    static async Task<TimeSpan> Play(MainWindow owner,XamlRoot root,RecordingRow row,uint part,TimeSpan resume,CancellationToken ct){
        using var route=await VideoPlayback.OpenRecordingAsync(AppPaths.DatabaseFile,row.Id,part,ct);ct.ThrowIfCancellationRequested();
        var video = new MediaPlayerElement
        {
            AreTransportControlsEnabled = true, Height = 240, MinWidth = 0,
            TransportControls = new MediaTransportControls { IsCompact = true, MinWidth = 0 }
        };
        var status=new TextBlock{TextWrapping=TextWrapping.Wrap};var panel=new StackPanel{Spacing=6};panel.Children.Add(video);panel.Children.Add(status);
        // A fixed height alone can make the presenter wider than the dialog.
        panel.SizeChanged += (_, args) =>
        {
            if (args.NewSize.Width <= 0) return;
            video.Width = args.NewSize.Width;
            video.Height = Math.Min(240, args.NewSize.Width * 9 / 16);
        };
        var dlg=new ContentDialog{XamlRoot=root,Title=row.Title+" · "+L.Tr("录制分卷")+" "+(part+1L),Content=panel,CloseButtonText=L.Tr("返回")};
        using var audio=new DesktopAudio(video,owner);using var src=MediaSource.CreateFromUri(route.Address);
        var queue=dlg.DispatcherQueue;bool active=true,failed=false;var timer=new DispatcherTimer{Interval=TimeSpan.FromMilliseconds(500)};
        timer.Tick+=(_,_)=>{if(active&&!failed){var clock=audio.Player.PlaybackSession;if(clock.NaturalDuration.TotalSeconds>0)status.Text=Duration(clock.Position)+" / "+Duration(clock.NaturalDuration);}};
        audio.Player.MediaOpened+=(_,_)=>queue.TryEnqueue(()=>{
            if (!active || ct.IsCancellationRequested) return;
            var session = audio.Player.PlaybackSession;
            if (session.CanSeek && resume > TimeSpan.Zero && resume < session.NaturalDuration - TimeSpan.FromSeconds(1))
                session.Position = resume;
            audio.Play();
        });
        audio.Player.MediaFailed+=(_,_)=>queue.TryEnqueue(()=>{if(active){failed=true;status.Text=L.Tr("无法读取录制文件");}});
        using var cancel=ct.Register(()=>queue.TryEnqueue(()=>dlg.Hide()));
        dlg.Opened+=(_,_)=>{audio.Player.Source=src;timer.Start();};
        try
        {
            await dlg.ShowAsync();
            return failed ? resume : audio.Player.PlaybackSession.Position;
        }
        finally{active=false;timer.Stop();audio.Player.Source=null;}
    }
}
