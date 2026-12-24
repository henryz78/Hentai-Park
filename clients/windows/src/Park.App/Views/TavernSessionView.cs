using System.Text;
using System.Text.Json;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Theme;
using Park.Core.Lifecycle;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Engine.Security;
using Park.Library;
using Windows.Storage.Pickers;
using WinRT.Interop;

namespace Park.App.Views;

internal static class TavernSessionView
{
    private sealed record Message(string Sender, string Content, string Role, string Status);

    public static async Task ShowAsync(ParkDatabase db, string id, string title, MainWindow window, XamlRoot root, CancellationToken ct)
    {
        using var editor = await db.OpenTavernSessionEditorAsync(id, ct);
        await ShowAsync(db, editor, title, window, root, ct);
    }

    public static async Task ShowAsync(ParkDatabase db, TavernSessionEditor editor, string title, MainWindow window, XamlRoot root, CancellationToken ct)
    {
        var session = RunSessionAsync(db, editor, title, window, root, ct);
        using var drain = ct.Register(() => PendingDisposals.Instance.Add(session.ContinueWith(_ => { }, TaskScheduler.Default)));
        await session;
    }

    private static async Task RunSessionAsync(ParkDatabase db, TavernSessionEditor editor, string title, MainWindow window, XamlRoot root, CancellationToken ct)
    {
        var id = editor.Id;
        var lastIndex = int.MaxValue;
        while (true)
        {
            ct.ThrowIfCancellationRequested();
            using var doc = JsonDocument.Parse(editor.Document);
            var data = doc.RootElement;
            if (data.GetProperty("id").GetString() != id) throw new InvalidDataException();
            static string Str(JsonElement o, string k) => o.TryGetProperty(k, out var x) && x.ValueKind == JsonValueKind.String ? x.GetString() ?? "" : "";
            var messages = data.GetProperty("messages").EnumerateArray().Select(x =>
            {
                var label = Str(x, "name");
                var role = Str(x, "role");
                var name = role switch { "user" => L.Tr("你"), "assistant" => L.Tr("角色"), _ => role };
                return new Message(string.IsNullOrWhiteSpace(label) ? name : label,
                    Str(x, "content"), role, Str(x, "status"));
            }).ToArray();
            var pane = new StackPanel { Spacing = 8 };
            var list = new ListView { ItemsSource = messages, MaxHeight = Math.Clamp(root.Size.Height * .42, 140, 420) };
            list.ContainerContentChanging += (_, args) =>
            {
                if (args.InRecycleQueue || args.Item is not Message message) return;
                var user = message.Role == "user";
                var row = new StackPanel { Spacing = 4, Padding = new Thickness(8), HorizontalAlignment = user ? HorizontalAlignment.Right : HorizontalAlignment.Left };
                var identity = new Grid { ColumnSpacing = 8, HorizontalAlignment = row.HorizontalAlignment };
                identity.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                identity.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                identity.Children.Add(new PersonPicture { DisplayName = message.Sender, Width = 26, Height = 26 });
                var name = new TextBlock { Text = message.Sender, TextWrapping = TextWrapping.Wrap,
                    VerticalAlignment = VerticalAlignment.Center, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold };
                Grid.SetColumn(name, 1);
                identity.Children.Add(name);
                row.Children.Add(identity);
                row.Children.Add(new TextBlock { Text = message.Content, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true });
                if (message.Status is "cancelled" or "error")
                    row.Children.Add(new TextBlock
                    {
                        Text = message.Status == "error" ? L.Tr("生成失败，请检查模型连接后重试") : L.Tr("已取消"),
                        TextWrapping = TextWrapping.Wrap, Foreground = ParkTheme.Current.OnSurfaceVariant,
                    });
                args.ItemContainer.HorizontalContentAlignment = HorizontalAlignment.Stretch;
                // The generated text template would otherwise swallow the custom message row.
                args.ItemContainer.ContentTemplate = null;
                args.ItemContainer.Content = row;
                args.Handled = true;
            };
            pane.Children.Add(list);
            if (messages.Length > 0)
            {
                list.SelectedIndex = Math.Clamp(lastIndex, 0, messages.Length - 1);
                list.Loaded += (_, _) => list.DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
                {
                    if (list.IsLoaded && list.SelectedItem != null) list.ScrollIntoView(list.SelectedItem);
                });
            }

            var draft = Str(data, "inputDraft");
            var input = new TextBox
            {
                PlaceholderText = L.Tr("输入消息"), AcceptsReturn = true,
                MaxHeight = 120, TextWrapping = TextWrapping.Wrap, Text = draft,
            };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(input, L.Tr("输入消息"));
            pane.Children.Add(input);
            var status = new TextBlock { TextWrapping = TextWrapping.Wrap,
                Text = draft.Length == 0 ? "" : L.Tr("草稿") };
            pane.Children.Add(status);

            var dialog = new ContentDialog
            {
                XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme,
                Title = title,
                Content = new ScrollViewer { Content=pane, MaxHeight=Math.Max(200,root.Size.Height*.72) },
                CloseButtonText = L.Tr("完成"),
            };
            string? command = null;
            var actions = new Park.App.Controls.FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
            pane.Children.Add(actions);
            void Command(string value) { command = value; dialog.Hide(); }
            var send = ParkKit.PrimaryButton(L.Tr("发送"), "\uE724", () => Command("发送"));
            actions.Children.Add(send);
            var messageMenu = new MenuFlyout();
            var sessionMenu = new MenuFlyout();
            var messageButton = new DropDownButton { Content = L.Tr("消息操作"), Flyout = messageMenu };
            messageButton.IsEnabled = list.SelectedIndex >= 0;
            list.SelectionChanged += (_, _) => messageButton.IsEnabled = list.SelectedIndex >= 0;
            actions.Children.Add(messageButton);
            actions.Children.Add(new DropDownButton { Content = L.Tr("会话"), Flyout = sessionMenu });
            void Menu(MenuFlyout target, string text, string? action = null)
            {
                var item = new MenuFlyoutItem { Text = L.Tr(text) };
                item.Click += (_, _) => Command(action ?? text);
                target.Items.Add(item);
            }
            if (messages.LastOrDefault()?.Role == "assistant")
            {
                Menu(sessionMenu, "重新生成");
                Menu(sessionMenu, "续写");
            }
            Menu(sessionMenu, "模型名称", "配置");
            foreach (var label in new[] { "用户人格", "关联世界书", "生成会话摘要", "导出会话" })
                Menu(sessionMenu, label);
            Menu(messageMenu, "从此处创建分支", "分支");
            foreach (var (label, operation) in new[] { ("编辑消息", "editMessage"), ("切换候选回复", "alternative"), ("回滚到此处", "rollback"), ("删除", "delete") })
            {
                var button = new MenuFlyoutItem { Text = L.Tr(label) };
                void RefreshAction()
                {
                    int index = list.SelectedIndex;
                    button.IsEnabled = index >= 0 && index < messages.Length && (operation switch
                    {
                        "rollback" => index + 1 < messages.Length,
                        "alternative" => data.TryGetProperty("alternatives", out var alternatives) &&
                            alternatives.ValueKind == JsonValueKind.Object &&
                            alternatives.TryGetProperty(index.ToString(System.Globalization.CultureInfo.InvariantCulture), out var variants) &&
                            variants.ValueKind == JsonValueKind.Array && variants.GetArrayLength() > 0,
                        _ => true
                    });
                }
                RefreshAction();
                list.SelectionChanged += (_, _) => RefreshAction();
                button.Click += (_, _) => Command(operation);
                messageMenu.Items.Add(button);
            }

            var writes = new SerialExecutor();
            var discard = ParkKit.TonalButton(L.Tr("丢弃编辑草稿？"), onClick: () => Command("discard"));
            discard.Visibility = Visibility.Collapsed;
            actions.Children.Add(discard);
            var delay = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(350) };
            var version = 0;
            async Task<bool> FlushInput()
            {
                delay.Stop();
                var value = input.Text;
                var revision = version;
                try
                {
                    await writes.RunAsync(() => editor.SaveDraftAsync(value));
                    if (revision == version) status.Text = value.Length > 0 ? L.Tr("草稿") : "";
                    discard.Visibility = Visibility.Collapsed;
                    return true;
                }
                catch
                {
                    if (revision == version) status.Text = L.Tr("保存失败，请重试");
                    discard.Visibility = Visibility.Visible;
                    return false;
                }
            }
            delay.Tick += async (_, _) => await FlushInput();
            input.TextChanged += (_, _) =>
            {
                version++;
                send.IsEnabled = !string.IsNullOrWhiteSpace(input.Text);
                delay.Stop();
                delay.Start();
            };
            send.IsEnabled = !string.IsNullOrWhiteSpace(input.Text);
            dialog.Closing += async (_, args) =>
            {
                var deferral = args.GetDeferral();
                input.IsReadOnly = true;
                try
                {
                    if (command != "discard" && !await FlushInput() && !ct.IsCancellationRequested)
                    {
                        args.Cancel = true;
                        command = null;
                        input.IsReadOnly = false;
                    }
                }
                finally { deferral.Complete(); }
            };
            var dialogQueue = dialog.DispatcherQueue;
            using (ct.Register(() => dialogQueue.TryEnqueue(() => dialog.Hide())))
            {
                try { await dialog.ShowAsync(); }
                finally { delay.Stop(); await writes.Settled; }
            }
            ct.ThrowIfCancellationRequested();
            lastIndex = list.SelectedIndex;
            var expected = editor.Document;
            if (command is "editMessage" or "alternative" or "rollback" or "delete")
            {
                if (lastIndex < 0 || lastIndex >= messages.Length) continue;
                var text = "";
                if (command != "alternative")
                {
                    var edit = command == "editMessage";
                    var keep = command == "rollback";
                    var field = new TextBox { Text = messages[lastIndex].Content, AcceptsReturn = true, TextWrapping = TextWrapping.Wrap, MaxHeight = 320 };
                    var confirm = new ContentDialog
                    {
                        XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme,
                        Title = L.Tr(edit ? "编辑消息" : keep ? "回滚到此处？" : "删除消息？"),
                        Content = edit ? field : new TextBlock { TextWrapping = TextWrapping.Wrap, Text = L.Tr(keep ?
                            "保留此条消息，删除后续消息。若要保留原对话，请选择从此处分支。" : "将删除此条及后续消息。") },
                        CloseButtonText = L.Tr("取消"),
                        PrimaryButtonText = L.Tr(edit ? "保存" : keep ? "回滚" : "删除"),
                        DefaultButton = ContentDialogButton.Close
                    };
                    if (await confirm.ShowAsync() != ContentDialogResult.Primary) continue;
                    if (edit && string.IsNullOrWhiteSpace(field.Text)) continue;
                    text = field.Text;
                }
                try { await editor.ChangeMessageAsync(expected, lastIndex, command, text, ct); }
                catch (Exception) when (!ct.IsCancellationRequested)
                {
                    await new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("操作失败，请重试"), CloseButtonText = L.Tr("确定") }.ShowAsync();
                }
                continue;
            }
            if (command=="生成会话摘要")
            {
                var visible=Str(data,"memory")+"\n"+string.Join("\n",messages.Select(m=>m.Sender+": "+m.Content));
                if(!string.IsNullOrWhiteSpace(visible) && Encoding.UTF8.GetByteCount(visible)<=256*1024)
                    await GenerateAsync(editor,visible,"summary",root,ct);
                else await new ContentDialog{XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme,Title=L.Tr("操作失败，请重试"),CloseButtonText=L.Tr("确定")}.ShowAsync();
                continue;
            }
            if (command == "配置") { await ConfigureModelAsync(root, ct); continue; }
            if (command == "用户人格") { await TavernSessionOptionsView.Persona(editor, root, ct); continue; }
            if (command == "关联世界书") { await TavernSessionOptionsView.Books(db, editor, window, root, ct); continue; }
            if (command == "发送")
            {
                var value = input.Text.Trim();
                if (value.Length > 0)
                {
                    await GenerateAsync(editor, value, "reply", root, ct);
                    lastIndex = int.MaxValue;
                }
                continue;
            }
            if (command == "重新生成") { await GenerateAsync(editor, "", "regenerate", root, ct); continue; }
            if (command == "续写") { await GenerateAsync(editor, "", "continuation", root, ct); continue; }
            if (command == "分支")
            {
                if (lastIndex < 0) continue;
                var branchDocument = await editor.BranchAsync(lastIndex, ct);
                using var branchDoc = JsonDocument.Parse(branchDocument);
                _ = branchDoc.RootElement.TryGetProperty("id", out _);
                var notice = new ContentDialog
                {
                    XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme,
                    Title = L.Tr("已创建分支"),
                    Content = new TextBlock { Text = L.Tr("分支已保存到酒馆") },
                    CloseButtonText = L.Tr("完成")
                };
                await notice.ShowAsync();
                continue;
            }
            if (command != "导出会话") return;
            ct.ThrowIfCancellationRequested();
            var bytes = await editor.ExportAsync(ct);
            ct.ThrowIfCancellationRequested();
            var picker = new FileSavePicker { SuggestedFileName = "conversation" };
            picker.FileTypeChoices.Add("JSON", [".json"]);
            InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(window));
            var dest = await picker.PickSaveFileAsync();
            ct.ThrowIfCancellationRequested();
            if (dest == null) return;
            using var tx = await dest.OpenTransactedWriteAsync();
            using var stream = tx.Stream.AsStreamForWrite();
            stream.SetLength(0);
            await stream.WriteAsync(bytes, ct);
            await stream.FlushAsync(ct);
            ct.ThrowIfCancellationRequested();
            await tx.CommitAsync();
            return;
        }
    }

    internal static async Task ConfigureModelAsync(XamlRoot root, CancellationToken ct)
    {
        var endpoint = new TextBox { Header = L.Tr("接口地址"), Text = AppSettings.Instance.TavernApiBase };
        var model = new TextBox { Header = L.Tr("模型名称"), Text = AppSettings.Instance.TavernModel };
        var key = new PasswordBox { Header = L.Tr("API 密钥") };
        var clear = new CheckBox { Content = L.Tr("清除已保存的密钥") };
        var modelList = new ComboBox { Header = L.Tr("模型名称"), IsEnabled = false, HorizontalAlignment = HorizontalAlignment.Stretch };
        modelList.SelectionChanged += (_, _) =>
        {
            if (modelList.SelectedItem is string selected && selected.Length > 0)
                model.Text = selected;
        };
        var loadModels = new Button { Content = L.Tr("获取模型") };
        var modelStatus = new TextBlock { TextWrapping = TextWrapping.Wrap };
        loadModels.Click += async (_, _) =>
        {
            if (!Uri.TryCreate(endpoint.Text.Trim(), UriKind.Absolute, out var uri) || uri.Scheme is not ("https" or "http"))
            {
                modelStatus.Text = L.Tr("接口地址无效");
                return;
            }
            var loadKey = key.Password;
            if (loadKey.Length == 0 && clear.IsChecked != true)
                loadKey = await SecretVault.ReadSecretAsync("tavern.apiKey", ct) ?? "";
            if (uri.Scheme == "http" && !IsLocal(uri) && loadKey.Length > 0)
            {
                modelStatus.Text = L.Tr("使用 HTTPS；仅本机地址允许 HTTP，且不能携带密钥。");
                return;
            }
            loadModels.IsEnabled = false;
            modelStatus.Text = L.Tr("加载中…");
            try
            {
                var models = await AppHost.Instance.TavernModels.ModelsAsync(uri.ToString(), loadKey, ct);
                modelList.ItemsSource = models;
                modelList.IsEnabled = models.Length > 0;
                modelStatus.Text = models.Length == 0 ? L.Tr("没有可用模型") : L.Tr("已加载") + $" ({models.Length})";
            }
            catch (OperationCanceledException)
            {
                if (ct.IsCancellationRequested) throw;
                modelStatus.Text = L.Tr("获取模型失败，请检查接口地址和密钥");
            }
            catch { modelStatus.Text = L.Tr("获取模型失败，请检查接口地址和密钥"); }
            finally { loadModels.IsEnabled = true; }
        };
        var temperature = new NumberBox { Header = L.Tr("温度"), Value = AppSettings.Instance.TavernTemperature, Minimum = 0, Maximum = 2, SmallChange = 0.1 };
        var maxTokens = new NumberBox { Header = L.Tr("最大输出 Token 数"), Value = AppSettings.Instance.TavernMaxTokens, Minimum = 1, Maximum = 32768, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Compact };
        var modelRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { loadModels } };
        var body = new StackPanel { Spacing = 8, Children = { endpoint, model, modelRow, modelList, modelStatus, key, temperature, maxTokens, clear,
            new TextBlock { Text = L.Tr("酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。"), TextWrapping = TextWrapping.Wrap } } };
        var dialog = new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("酒馆需要自行配置 AI 服务"), Content = body, PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
        dialog.PrimaryButtonClick += (_, args) =>
        {
            if (!Uri.TryCreate(endpoint.Text.Trim(), UriKind.Absolute, out var uri) || uri.Scheme is not ("https" or "http") || string.IsNullOrWhiteSpace(model.Text))
            {
                args.Cancel = true;
                endpoint.Description = L.Tr("接口地址无效");
                return;
            }
            if (uri.Scheme == "http" && !IsLocal(uri) && key.Password.Length > 0)
            {
                args.Cancel = true;
                endpoint.Description = L.Tr("使用 HTTPS；仅本机地址允许 HTTP，且不能携带密钥。");
            }
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary) return;
        AppSettings.Instance.TavernApiBase = endpoint.Text;
        AppSettings.Instance.TavernModel = model.Text;
        AppSettings.Instance.TavernTemperature = temperature.Value is double t && double.IsFinite(t) ? t : 0.8;
        AppSettings.Instance.TavernMaxTokens = maxTokens.Value is double n && double.IsFinite(n) ? (int)Math.Round(n) : 2048;
        var savedKey = clear.IsChecked == true
            ? ""
            : key.Password.Length > 0
                ? key.Password
                : await SecretVault.ReadSecretAsync("tavern.apiKey", ct) ?? "";
        await SecretVault.SaveSecretAsync("tavern.apiKey", savedKey, ct);
    }

    private static bool IsLocal(Uri uri) => uri.Host.Equals("localhost", StringComparison.OrdinalIgnoreCase) || uri.Host is "127.0.0.1" or "[::1]";

    private static async Task GenerateAsync(TavernSessionEditor editor, string input, string mode, XamlRoot root, CancellationToken ct)
    {
        var settings = AppSettings.Instance;
        if (!Uri.TryCreate(settings.TavernApiBase, UriKind.Absolute, out var endpoint) || string.IsNullOrWhiteSpace(settings.TavernModel))
        {
            await new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("模型配置无效"), Content = L.Tr("接口地址无效"), CloseButtonText = L.Tr("确定") }.ShowAsync();
            await ConfigureModelAsync(root, ct);
            return;
        }
        var key = await SecretVault.ReadSecretAsync("tavern.apiKey", ct) ?? "";
        if (endpoint.Scheme == "http" && !IsLocal(endpoint) && key.Length > 0)
        {
            await new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("模型配置无效"), Content = L.Tr("使用 HTTPS；仅本机地址允许 HTTP，且不能携带密钥。"), CloseButtonText = L.Tr("确定") }.ShowAsync();
            return;
        }
        var summary=mode=="summary";
        var expected=editor.Document;
        string prompt;
        if(summary)
            prompt=JsonSerializer.Serialize(new[]{
                new {role="system",content="Summarize established events, characters, relationships and unresolved goals into concise story memory. Do not invent events."},
                new {role="user",content=input}});
        else {
            var terms = await TavernModelService.WorldbookTermsAsync(L.CurrentLocale, ct);
            await editor.BeginReplyAsync(mode,input,ct);
            try {prompt=await editor.PromptAsync(JsonSerializer.Serialize(new {contextTokens=65536,maxTokens=settings.TavernMaxTokens}),terms,mode,ct);}
            catch { await editor.FinishAsync(ct.IsCancellationRequested ? "cancelled" : "error", ""); throw; }
        }
        var output = new StringBuilder();
        var gate = new object();
        var display = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var progress = new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("正在生成回复…"), Content = new ScrollViewer { Content = display, MaxHeight = 420 }, CloseButtonText = L.Tr("停止生成") };
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var dispatcher = progress.DispatcherQueue;
        var generation = AppHost.Instance.TavernModels.GenerateAsync(settings.TavernApiBase, settings.TavernModel, key, prompt,
            settings.TavernTemperature, (uint)settings.TavernMaxTokens, delta =>
            {
                lock (gate) output.Append(delta);
                dispatcher.TryEnqueue(() => { lock (gate) display.Text = output.ToString(); });
            }, linked.Token);
        string Snapshot() { lock (gate) return output.ToString(); }
        var checkpoint = summary ? Task.CompletedTask : Task.Run(async () =>
        {
            try
            {
                while (!linked.IsCancellationRequested)
                {
                    await Task.Delay(500, linked.Token);
                    var snapshot = Snapshot();
                    if (snapshot.Length > 0) await editor.CheckpointAsync(snapshot, linked.Token);
                }
            }
            catch (OperationCanceledException) { }
        });
        var opened = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        progress.Opened += (_, _) => opened.TrySetResult();
        var status = "complete";
        try
        {
            // Fast failures can precede Opened. Hide only a dialog the user has not dismissed.
            var dismissed = progress.ShowAsync().AsTask();
            if (await Task.WhenAny(dismissed, generation) == generation &&
                await Task.WhenAny(dismissed, opened.Task) == opened.Task && !dismissed.IsCompleted)
                progress.Hide();
            await dismissed;
            if (!generation.IsCompleted) linked.Cancel();
            await generation;
        }
        catch
        {
            status = linked.IsCancellationRequested ? "cancelled" : "error";
        }
        finally
        {
            linked.Cancel();
            // A failed dialog must also stop the producer before we commit the last delta.
            try { await generation; } catch { }
            try { await checkpoint; } catch { /* The final snapshot supersedes this checkpoint. */ }
        }
        string complete = Snapshot();
        if (status == "complete" && string.IsNullOrWhiteSpace(complete)) status = "error";
        if (!summary)
        {
            while (true)
            {
                try
                {
                    using var finish = new CancellationTokenSource(TimeSpan.FromSeconds(5));
                    await editor.FinishAsync(status, complete, finish.Token);
                    break;
                }
                catch when (!ct.IsCancellationRequested)
                {
                    var retry = new ContentDialog
                    {
                        XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("回复暂存于当前页面，保存失败，请重试"),
                        Content = new ScrollViewer { MaxHeight = 300, Content = new TextBlock {
                            Text = complete, IsTextSelectionEnabled = true, TextWrapping = TextWrapping.Wrap } },
                        PrimaryButtonText = L.Tr("重试"), CloseButtonText = L.Tr("取消"),
                    };
                    if (await retry.ShowAsync() != ContentDialogResult.Primary) return;
                }
            }
        }
        if (ct.IsCancellationRequested || status == "cancelled") return;
        if (status == "error" || (summary && Encoding.UTF8.GetByteCount(complete) > 256 * 1024))
        {
            await new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("生成失败，请检查模型连接后重试"), CloseButtonText = L.Tr("确定") }.ShowAsync();
        }
        else if (summary)
        {
            var preview = new ContentDialog { XamlRoot = root, RequestedTheme = ParkTheme.DialogTheme, Title = L.Tr("生成会话摘要"),
                Content = new ScrollViewer { MaxHeight = 400, Content = new TextBlock {
                    Text = complete, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true } },
                PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
            if (await preview.ShowAsync() == ContentDialogResult.Primary)
                await editor.SetSummaryAsync(expected, complete, ct);
        }
    }
}
