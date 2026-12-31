using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class WorkInformation
{
    public static Grid Create(WorkItem work, SourceManifest source, MainWindow window, Park.Engine.Sources.RankingBoard? board = null)
    {
        var host = new Grid { Padding = new Thickness(24, 18, 24, 32) };
        CancellationTokenSource? loading = null;
        var loaded = false;

        async Task ReadAsync(SiteVerification? resume = null)
        {
            if (loading != null || loaded || !host.IsLoaded) return;
            using var request = new CancellationTokenSource();
            loading = request;
            host.Children.Clear();
            host.Children.Add(ParkKit.PageLoading());
            try
            {
                var data = await AppHost.Instance.Sources.FetchMetadataAsync(work.Source, work.Id,
                    request.Token, (page, token) => SiteReview.ShowAsync(host, window, page, token), resume,
                    board, work.RawJson["url"]?.ToString());
                request.Token.ThrowIfCancellationRequested();
                var content = new StackPanel { Spacing = 12, MaxWidth = 900, HorizontalAlignment = HorizontalAlignment.Left };
                var titles = new DiscoveryTitles();
                var title = ParkKit.SerifHeader(data["title"]!.ToString(), 26);
                titles.BindText(title);
                content.Children.Add(title);
                content.Children.Add(titles.Controls);
                void AddText(string value)
                {
                    if (!string.IsNullOrWhiteSpace(value))
                        content.Children.Add(new TextBlock { Text = value, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true });
                }
                var code=data["code"]?.ToString()??"";
                AddText(code);
                var category=board?.Category ?? source.Category;
                var term=(category=="jav"?code:data["title"]?.ToString())?.Trim()??"";
                if(term.Length>0){
                    var target=ParkKit.TonalButton(L.Tr(category=="jav"?"搜索 JAV 站点":"搜索"),onClick:()=>{
                        // Read live settings and source state at activation, not while showing a cached record.
                        var sites=AppHost.Instance.Sources.AllSources.Where(s=>s.Enabled&&s.Manifest.Category==category&&
                            s.Manifest.Capabilities is { Search:true, MetadataOnly:false, RankingOnly:false }&&
                            !(s.Manifest.RawManifest["reverseSearchOnly"] is System.Text.Json.Nodes.JsonValue reverse&&reverse.TryGetValue<bool>(out var only)&&only)).ToArray();
                        string preference=Park.Core.Configuration.AppSettings.Instance.MetadataSearchDestination(category);
                        var chosen=preference=="preferred"?sites.FirstOrDefault():sites.FirstOrDefault(s=>s.Key==preference);
                        if(chosen!=null)window.OpenSource(chosen.Key,term,category:category,returnView:host);
                        else window.SearchAcrossSources(term,category,returnView:host);
                    });
                    content.Children.Add(target);
                    var alternatives=AppHost.Instance.Sources.AllSources.Where(s=>s.Enabled&&s.Key!=source.Key&&s.Manifest.OffersReference(category)&&s.Manifest.Capabilities.MetadataSearch).ToArray();
                    if(alternatives.Length>0){
                        var change=ParkKit.TonalButton(L.Tr("资料来源"));var menu=new MenuFlyout();
                        foreach(var site in alternatives){var option=new MenuFlyoutItem{Text=site.Manifest.Name};option.Click+=(_,_)=>window.OpenSource(site.Key,term,category:category,returnView:host);menu.Items.Add(option);}
                        change.Flyout=menu;content.Children.Add(change);
                    }
                }
                if (data["cover"]?.ToString() is { Length: > 0 } cover)
                {
                    var image = new Image { MaxHeight = 300, Stretch = Stretch.Uniform, HorizontalAlignment = HorizontalAlignment.Left };
                    content.Children.Add(image);
                    WorkCardBuilder.BindCover(source,cover,image,forced:work.CoverBlurred);
                }
                if (data["description"]?.ToString() is { Length: > 0 } description)
                {
                    var block = new TextBlock { Text = description, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true };
                    titles.BindText(block);
                    content.Children.Add(block);
                }
                foreach (var (key, label) in new[] {
                    ("releaseDate", "发行日期"), ("duration", "时长"), ("director", "导演"), ("studio", "制作商"),
                    ("publisher", "发行商"), ("series", "系列"), ("rating", "评分"), ("actors", "演员"), ("authors", "作者") })
                {
                    var value = data[key] is JsonArray array
                        ? string.Join(", ", array.Select(item => item?.ToString()).Where(item => !string.IsNullOrWhiteSpace(item)))
                        : data[key]?.ToString();
                    if (!string.IsNullOrWhiteSpace(value)) AddText(L.Tr(label) + "  " + value);
                }
                if (data["tags"] is JsonArray tags && tags.Count > 0)
                {
                    var names = tags.OfType<JsonValue>().Select(tag => tag.ToString()).Distinct().ToArray();
                    var terms = names.Select(name => new Park.Native.Bindings.DictionaryTerm(name, "")).ToArray();
                    var labels = await DetailTagMenu.ReadLabelsAsync(work.Source, terms, request.Token);
                    request.Token.ThrowIfCancellationRequested();
                    var flow = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 4 };
                    flow.Children.Add(new TextBlock { Text = L.Tr("标签") });
                    var updates = new Dictionary<string, Action<string?>>();
                    foreach (var name in names)
                    {
                        var local = labels?.GetValueOrDefault(("", name));
                        var block = new TextBlock { Text = local ?? name, IsTextSelectionEnabled = true };
                        updates[name] = titles.BindTag(block, name, "", local);
                        flow.Children.Add(block);
                    }
                    content.Children.Add(flow);
                    if (names.Length > 0 && DictionarySettings.Offered(work.Source, L.CurrentLocale))
                    {
                        content.Children.Add(new DictionaryReminder(window, work.Source, labels != null, async token =>
                        {
                            var current = await DetailTagMenu.ReadLabelsAsync(work.Source, terms, token);
                            token.ThrowIfCancellationRequested();
                            foreach (var (name, update) in updates) update(current?.GetValueOrDefault(("", name)));
                            return current != null;
                        }));
                    }
                }
                host.Children.Clear();
                host.Children.Add(new ScrollViewer { Content = content });
                loaded = true;
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                host.Children.Clear();
                var verify = VerificationView.Action(error, ReadAsync);
                var retry = verify ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = ReadAsync());
                var message = error switch
                {
                    SourceError { Code: "LOGIN_REQUIRED" } or SourceError { Status: 401 } =>
                        L.Tr("这个站点需要登录后才能浏览"),
                    _ when verify != null => L.Tr("站点验证暂未完成"),
                    SourceError se => L.TranslatePlugin(source.I18n, se.RawMessage, se.Params),
                    _ => L.Tr("站点加载失败，请重试")
                };
                host.Children.Add(ParkKit.EmptyState("\uE783", message, source.Name, retry));
            }
            finally
            {
                if (ReferenceEquals(loading, request)) loading = null;
            }
        }
        host.Loaded += (_, _) => _ = ReadAsync();
        host.Unloaded += (_, _) => { loading?.Cancel(); loading = null; };
        return host;
    }
}
