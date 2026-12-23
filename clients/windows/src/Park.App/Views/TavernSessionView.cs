using System.Text;
using System.Text.Json;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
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
    private sealed record Message(string Sender, string Content, string Role);

    public static async Task ShowAsync(ParkDatabase db, string id, string title, MainWindow window, XamlRoot root, CancellationToken ct)
    {
        using var editor = await db.OpenTavernSessionEditorAsync(id, ct);
        var lastIndex = int.MaxValue;
        string? pendingDraft=null;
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
                return new Message(string.IsNullOrWhiteSpace(label) ? name : label, Str(x, "content"), role);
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
                list.Loaded += (_, _) => list.ScrollIntoView(list.SelectedItem);
            }

            var draft = pendingDraft ?? Str(data, "inputDraft");
            var input = new TextBox { Header = L.Tr("发送"), Text = draft, AcceptsReturn = true, MaxHeight = 120, TextWrapping = TextWrapping.Wrap };
            pane.Children.Add(input);
            if (draft.Length > 0) pane.Children.Add(new TextBlock { Text = L.Tr("草稿"), TextWrapping = TextWrapping.Wrap });

            var dialog = new ContentDialog
            {
                XamlRoot = root,
                Title = title,
                Content = new ScrollViewer { Content=pane, MaxHeight=Math.Max(200,root.Size.Height*.72) },
                CloseButtonText = L.Tr("完成"),
                SecondaryButtonText = L.Tr("导出会话"),
            };
            string? command = null;
            var actions = new Park.App.Controls.FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
            pane.Children.Add(actions);
            void Command(string value) { command = value; dialog.Hide(); }
            var send = new Button { Content = L.Tr("发送") };
            send.Click += (_, _) => Command("发送");
            actions.Children.Add(send);
            if (messages.LastOrDefault()?.Role == "assistant")
            {
                var regenerate = new Button { Content = L.Tr("重新生成") };
                regenerate.Click += (_, _) => Command("重新生成");
                actions.Children.Add(regenerate);
                var continueReply = new Button { Content = L.Tr("续写") };
                continueReply.Click += (_, _) => Command("续写");
                actions.Children.Add(continueReply);
            }
            var configure = new Button { Content = L.Tr("模型名称") };
            configure.Click += (_, _) => Command("配置");
            actions.Children.Add(configure);
            foreach (var label in new[] { "用户人格", "关联世界书", "生成会话摘要" })
            {
                var button = new Button { Content = L.Tr(label) };
                button.Click += (_, _) => Command(label);
                actions.Children.Add(button);
            }
            var branch = new Button { Content = L.Tr("从此处创建分支"), IsEnabled = messages.Length > 0 };
            branch.Click += (_, _) => Command("分支");
            actions.Children.Add(branch);

            var expected = editor.Document;
            foreach (var (label, operation) in new[] { ("编辑消息", "editMessage"), ("切换候选回复", "alternative"), ("回滚到此处", "rollback"), ("删除", "delete") })
            {
                var button = new Button { Content = L.Tr(label) };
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
                actions.Children.Add(button);
            }
            var result = await dialog.ShowAsync();
            ct.ThrowIfCancellationRequested();
            lastIndex = list.SelectedIndex;
            pendingDraft=input.Text;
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
                        XamlRoot = root,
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
                    await new ContentDialog { XamlRoot = root, Title = L.Tr("操作失败，请重试"), CloseButtonText = L.Tr("确定") }.ShowAsync();
                }
                continue;
            }
            if (command=="生成会话摘要")
            {
                var visible=Str(data,"memory")+"\n"+string.Join("\n",messages.Select(m=>m.Sender+": "+m.Content));
                if(!string.IsNullOrWhiteSpace(visible) && Encoding.UTF8.GetByteCount(visible)<=256*1024)
                    await GenerateAsync(editor,visible,"summary",root,ct);
                else await new ContentDialog{XamlRoot=root,Title=L.Tr("操作失败，请重试"),CloseButtonText=L.Tr("确定")}.ShowAsync();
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
                    pendingDraft=null;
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
                    XamlRoot = root,
                    Title = L.Tr("已创建分支"),
                    Content = new TextBlock { Text = L.Tr("分支已保存到酒馆") },
                    CloseButtonText = L.Tr("完成")
                };
                await notice.ShowAsync();
                continue;
            }
            if (result != ContentDialogResult.Secondary) return;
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
        var dialog = new ContentDialog { XamlRoot = root, Title = L.Tr("酒馆需要自行配置 AI 服务"), Content = body, PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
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
            await new ContentDialog { XamlRoot = root, Title = L.Tr("模型配置无效"), Content = L.Tr("接口地址无效"), CloseButtonText = L.Tr("确定") }.ShowAsync();
            await ConfigureModelAsync(root, ct);
            return;
        }
        var key = await SecretVault.ReadSecretAsync("tavern.apiKey", ct) ?? "";
        if (endpoint.Scheme == "http" && !IsLocal(endpoint) && key.Length > 0)
        {
            await new ContentDialog { XamlRoot = root, Title = L.Tr("模型配置无效"), Content = L.Tr("使用 HTTPS；仅本机地址允许 HTTP，且不能携带密钥。"), CloseButtonText = L.Tr("确定") }.ShowAsync();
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
            await editor.BeginReplyAsync(mode,input,ct);
            try {prompt=await editor.PromptAsync(JsonSerializer.Serialize(new {contextTokens=65536,maxTokens=settings.TavernMaxTokens}),"{}",mode,ct);}
            catch {await editor.RecoverAsync(CancellationToken.None);throw;}
        }
        var output = new StringBuilder();
        var gate = new object();
        var display = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var progress = new ContentDialog { XamlRoot = root, Title = L.Tr("正在生成回复…"), Content = new ScrollViewer { Content = display, MaxHeight = 420 }, CloseButtonText = L.Tr("停止生成") };
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var generation = AppHost.Instance.TavernModels.GenerateAsync(settings.TavernApiBase, settings.TavernModel, key, prompt,
            settings.TavernTemperature, (uint)settings.TavernMaxTokens, delta =>
            {
                lock (gate) output.Append(delta);
                progress.DispatcherQueue.TryEnqueue(() => { lock (gate) display.Text = output.ToString(); });
            }, linked.Token);
        var checkpoint = summary ? Task.CompletedTask : Task.Run(async () =>
        {
            try
            {
                while (!linked.IsCancellationRequested)
                {
                    await Task.Delay(500, linked.Token);
                    string snapshot;
                    lock (gate) snapshot = output.ToString();
                    if (snapshot.Length > 0) await editor.CheckpointAsync(snapshot, linked.Token);
                }
            }
            catch (OperationCanceledException) { }
        });
        _ = generation.ContinueWith(_ => progress.DispatcherQueue.TryEnqueue(progress.Hide), TaskScheduler.Default);
        try
        {
            await progress.ShowAsync();
            if (!generation.IsCompleted) linked.Cancel();
            await generation;
            linked.Cancel();
            await checkpoint;
            string complete;
            lock (gate) complete = output.ToString();
            if(summary) {
                if(string.IsNullOrWhiteSpace(complete)||Encoding.UTF8.GetByteCount(complete)>256*1024)throw new InvalidDataException();
                var preview=new ContentDialog {XamlRoot=root,Title=L.Tr("生成会话摘要"),
                    Content=new ScrollViewer {MaxHeight=400,Content=new TextBlock{Text=complete,TextWrapping=TextWrapping.Wrap,IsTextSelectionEnabled=true}},
                    PrimaryButtonText=L.Tr("保存"),CloseButtonText=L.Tr("取消")};
                if(await preview.ShowAsync()==ContentDialogResult.Primary)await editor.SetSummaryAsync(expected,complete,ct);
                return;
            }
            await editor.FinishAsync("complete", complete, ct);
        }
        catch (OperationCanceledException)
        {
            linked.Cancel();
            try { await checkpoint; } catch { }
            if(!summary) try { await editor.RecoverAsync(CancellationToken.None); } catch { }
        }
        catch
        {
            linked.Cancel();
            try { await checkpoint; } catch { }
            if(!summary) try { await editor.RecoverAsync(CancellationToken.None); } catch { }
            await new ContentDialog { XamlRoot = root, Title = L.Tr("生成失败，请检查模型连接后重试"), CloseButtonText = L.Tr("确定") }.ShowAsync();
        }
    }
}
