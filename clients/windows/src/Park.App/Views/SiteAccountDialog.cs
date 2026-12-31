using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Park.App.Services;
using Park.Core.Localization;
using Park.Engine.Sources;

namespace Park.App.Views;

internal static class SiteAccountDialog
{
    internal static void Attach(MenuFlyout menu, FrameworkElement anchor, InstalledSourceRecord source)
    {
        var item = new MenuFlyoutItem { Text = L.Tr("站点账号"), IsEnabled = false };
        menu.Items.Add(item);
        bool loading = false;
        menu.Opening += async (_, _) =>
        {
            if (!source.Enabled) { item.Visibility = Visibility.Collapsed; return; }
            if (loading) return;
            loading = true;
            item.Text = L.Tr("站点账号") + " · " + L.Tr("正在加载");
            item.IsEnabled = false;
            try
            {
                var manifest = await AppHost.Instance.Sources.ReadPluginManifestAsync(source, CancellationToken.None);
                var supported = manifest.RawManifest["account"] is JsonObject &&
                    manifest.RawManifest["capabilities"]?["status"]?.GetValue<bool>() == true;
                item.Text = L.Tr("站点账号");
                item.Visibility = supported && source.Enabled ? Visibility.Visible : Visibility.Collapsed;
            }
            catch
            {
                item.Text = L.Tr("站点账号") + " · " + L.Tr("加载失败") + " · " + L.Tr("重试");
                item.Visibility = source.Enabled ? Visibility.Visible : Visibility.Collapsed;
            }
            finally { loading = false; item.IsEnabled = true; }
        };
        item.Click += async (_, _) =>
        {
            if (source.Enabled && anchor.XamlRoot is { } root) await ShowAsync(root, source);
        };
    }

    internal static async Task ShowAsync(XamlRoot root, InstalledSourceRecord source)
    {
        var manager = AppHost.Instance.Sources;
        var fingerprint = source.ScriptSha256;
        var panel = new StackPanel { Spacing = 12 };
        var message = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        AutomationProperties.SetLiveSetting(message, AutomationLiveSetting.Polite);
        var progress = new ProgressBar { IsIndeterminate = true, Visibility = Visibility.Collapsed };
        var container = new StackPanel { Spacing = 8 };
        container.Children.Add(progress);
        container.Children.Add(message);
        container.Children.Add(panel);
        var dialog = new ContentDialog { XamlRoot = root, Title = source.Manifest.Name + " · " + L.Tr("站点账号"),
            CloseButtonText = L.Tr("关闭"), Content = container };
        using var lifetime = new CancellationTokenSource();
        void ClearSecrets()
        {
            foreach (var secret in panel.Children.OfType<PasswordBox>()) secret.Password = "";
        }
        dialog.Closed += (_, _) =>
        {
            lifetime.Cancel();
            ClearSecrets();
        };
        void Feedback(string text)
        {
            message.Text = text;
            message.Visibility = text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        }
        bool busy = false;
        async Task ShowStatus(JsonObject? verified = null)
        {
            ClearSecrets();
            panel.Children.Clear();
            var manifest = await manager.ReadPluginManifestAsync(source, lifetime.Token);
            lifetime.Token.ThrowIfCancellationRequested();
            if (manifest.RawManifest["account"] is not JsonObject form ||
                manifest.RawManifest["capabilities"]?["status"]?.GetValue<bool>() != true)
            {
                panel.Children.Add(new TextBlock { Text = L.Tr("此站点不支持账号登录。"), TextWrapping = TextWrapping.Wrap });
                return;
            }
            var status = verified ?? await manager.AccountStatusAsync(source, fingerprint, lifetime.Token);
            lifetime.Token.ThrowIfCancellationRequested();
            string Caption(JsonNode? key) => L.TranslatePlugin(manifest.I18n, key?.ToString() ?? "");
            if (status["loggedIn"]!.GetValue<bool>())
            {
                panel.Children.Add(new TextBlock { Text = status["name"]?.ToString() is { Length: > 0 } name ? name : L.Tr("已登录") });
                var logout = new Button { Content = L.Tr("退出登录") };
                var confirm = new MenuFlyout();
                var action = new MenuFlyoutItem { Text = L.Tr("确定") };
                action.Click += async (_, _) => { confirm.Hide(); await Run(() => Update(null)); };
                confirm.Items.Add(action);
                var cancel = new MenuFlyoutItem { Text = L.Tr("取消") };
                cancel.Click += (_, _) => confirm.Hide();
                confirm.Items.Add(cancel);
                logout.Flyout = confirm;
                panel.Children.Add(logout);
            }
            else if (form["fields"] is JsonArray fields && fields.Count > 0)
            {
                panel.Children.Add(new TextBlock { Text = L.Tr("登录信息会发送给原站，登录会话会保存在本机。"), TextWrapping = TextWrapping.Wrap });
                if (form["hint"]?.ToString() is { Length: > 0 } hint)
                    panel.Children.Add(new TextBlock { Text = Caption(hint), TextWrapping = TextWrapping.Wrap });
                var inputs = new Dictionary<string, Func<string>>();
                var fieldsByKey = new Dictionary<string, Control>();
                var required = new Dictionary<string,string>();
                foreach (var field in fields.OfType<JsonObject>())
                {
                    if (field["key"]?.ToString() is not { Length: > 0 } key) continue;
                    var label = Caption(field["label"] ?? field["key"]);
                    if (field["optional"]?.GetValue<bool>() != true) required[key] = label;
                    if (field["secret"]?.GetValue<bool>() == true || form["type"]?.ToString() is "session" or "cookies")
                    {
                        var secret = new PasswordBox { Header = new TextBlock { Text = label, TextWrapping = TextWrapping.Wrap } };
                        fieldsByKey[key] = secret;
                        panel.Children.Add(secret); inputs[key] = () => secret.Password;
                    }
                    else
                    {
                        var text = new TextBox { Header = new TextBlock { Text = label, TextWrapping = TextWrapping.Wrap } };
                        fieldsByKey[key] = text;
                        panel.Children.Add(text); inputs[key] = () => text.Text;
                    }
                    AutomationProperties.SetName(fieldsByKey[key], label);
                    AutomationProperties.SetIsRequiredForForm(fieldsByKey[key], required.ContainsKey(key));
                }
                var login = new Button { Content = L.Tr("登录") };
                login.Click += async (_, _) =>
                {
                    if (busy) return;
                    var missing = required.Where(field => fieldsByKey[field.Key] is PasswordBox
                        ? inputs[field.Key]().Length == 0
                        : string.IsNullOrWhiteSpace(inputs[field.Key]())).ToArray();
                    foreach (var field in fieldsByKey.Values) AutomationProperties.SetHelpText(field, "");
                    if (missing.Length > 0)
                    {
                        string Required(string labels) => L.Tr("请填写：{fields}", new Dictionary<string,object?> { ["fields"] = labels });
                        Feedback(Required(string.Join(", ", missing.Select(field => field.Value))));
                        foreach (var field in missing)
                            AutomationProperties.SetHelpText(fieldsByKey[field.Key], Required(field.Value));
                        var first = fieldsByKey[missing[0].Key];
                        first.Focus(FocusState.Programmatic);
                        first.StartBringIntoView();
                        return;
                    }
                    var values = new JsonObject();
                    foreach (var (key, read) in inputs) values[key] = read();
                    await Run(() => Update(values), verifying: true);
                };
                panel.Children.Add(login);
            }
            else panel.Children.Add(new TextBlock { Text = L.Tr("已退出登录") });
        }
        async Task Update(JsonObject? values)
        {
            var status = await manager.ChangeAccountAsync(source, fingerprint, values, lifetime.Token);
            lifetime.Token.ThrowIfCancellationRequested();
            if (status["loggedIn"]!.GetValue<bool>() != (values != null)) throw new InvalidDataException();
            await ShowStatus(status);
        }
        async Task Run(Func<Task> operation, bool verifying = false)
        {
            if (busy || lifetime.IsCancellationRequested) return;
            busy = true;
            progress.Visibility = Visibility.Visible;
            foreach (var control in panel.Children.OfType<Control>()) control.IsEnabled = false;
            Feedback(L.Tr(verifying ? "正在验证" : "正在加载"));
            message.StartBringIntoView();
            try { await operation(); Feedback(""); }
            catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
            catch
            {
                if (lifetime.IsCancellationRequested) return;
                Feedback(L.Tr("操作失败，请重试"));
                message.StartBringIntoView();
                if (panel.Children.Count == 0)
                {
                    var retry = new Button { Content = L.Tr("重试") };
                    retry.Click += async (_, _) => await Run(() => ShowStatus());
                    panel.Children.Add(retry);
                }
            }
            finally
            {
                busy = false;
                progress.Visibility = Visibility.Collapsed;
                foreach (var control in panel.Children.OfType<Control>()) control.IsEnabled = true;
            }
        }
        dialog.Opened += async (_, _) => await Run(() => ShowStatus());
        await dialog.ShowAsync();
    }
}
