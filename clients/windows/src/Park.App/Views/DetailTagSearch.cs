using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class DetailTagSearch
{
    public static Button Chip(string label, int? count = null, Action? click = null)
    {
        var button = ParkKit.TonalButton(label, onClick: click);
        button.MinHeight = 28;
        button.MinWidth = 32;
        button.Padding = new Thickness(8, 4, 8, 4);
        button.CornerRadius = new CornerRadius(16);
        var text = new TextBlock { FontSize = 12.5, TextWrapping = TextWrapping.Wrap };
        text.Inlines.Add(new Microsoft.UI.Xaml.Documents.Run { Text = label });
        if (count.HasValue)
            text.Inlines.Add(new Microsoft.UI.Xaml.Documents.Run { Text = "  " + count.Value.ToString("N0"),
                Foreground = ParkTheme.Current.OnSurfaceVariant, FontSize = 11 });
        button.Content = text;
        return button;
    }

    public static FlowWrapPanel AddGroup(StackPanel list, string title)
    {
        var row = new Grid { RowSpacing = 4 };
        var label = new TextBlock { Text = title, FontSize = 12.5, Foreground = ParkTheme.Current.OnSurfaceVariant,
            Margin = new Thickness(0, 4, 8, 0), TextWrapping = TextWrapping.Wrap };
        var tags = new FlowWrapPanel { HorizontalSpacing = 4, VerticalSpacing = 4 };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        row.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        row.Children.Add(label);
        row.Children.Add(tags);
        list.Children.Add(row);
        return tags;
    }

    public static StackPanel Groups()
    {
        var list = new StackPanel { Spacing = 4 };
        list.SizeChanged += (_, args) =>
        {
            var width = 48d;
            foreach (var row in list.Children.OfType<Grid>())
            {
                var label = (TextBlock)row.Children[0];
                label.Measure(new Windows.Foundation.Size(double.PositiveInfinity, double.PositiveInfinity));
                width = Math.Max(width, label.DesiredSize.Width + 4);
            }
            bool stacked = width > args.NewSize.Width / 3;
            foreach (var row in list.Children.OfType<Grid>())
            {
                row.ColumnDefinitions[0].Width = new GridLength(stacked ? 0 : width);
                Grid.SetColumnSpan((FrameworkElement)row.Children[0], stacked ? 2 : 1);
                Grid.SetColumn((FrameworkElement)row.Children[1], 1);
                Grid.SetRow((FrameworkElement)row.Children[1], stacked ? 1 : 0);
                row.RowSpacing = stacked ? 4 : 0;
            }
        };
        return list;
    }

    public static Button? Create(WorkDetail detail,Action<string,string,System.Text.Json.Nodes.JsonObject?> search,IReadOnlyDictionary<(string,string),string> labels, Func<string, string> translate)
    {
        TagSearchSelection Selection()=>new(detail.TagGroups,detail.Item.RawJson);
        if(!Selection().Available)return null;
        var button=ParkKit.TonalButton(L.Tr("多选标签"));
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(button,L.Tr("多选标签"));
        button.Click+=async (_,_)=>{
            if(!button.IsEnabled)return;
            button.IsEnabled=false;
            try {
                var model=Selection();
                var dialog=new ContentDialog {XamlRoot=button.XamlRoot,Title=L.Tr("多选标签"),CloseButtonText=L.Tr("取消"),
                    PrimaryButtonText=L.Tr("搜索"),IsPrimaryButtonEnabled=false,DefaultButton=ContentDialogButton.Close};
                var list = Groups();
                var choices = new List<(Button Box, string Term, string Label)>();
                bool closed=false;
                void Refresh(){
                    foreach (var choice in choices)
                    {
                        var active = model.IsSelected(choice.Term);
                        choice.Box.IsEnabled = model.CanToggle(choice.Term);
                        choice.Box.Background = active ? ParkTheme.Current.SecondaryContainer : ParkTheme.Current.ContainerHighest;
                        ((TextBlock)choice.Box.Content).Text = (active ? "✓  " : "") + choice.Label;
                    }
                    dialog.IsPrimaryButtonEnabled=model.Count>=2;
                    dialog.PrimaryButtonText=L.Tr("搜索（{count}）",new Dictionary<string,object?>{{"count",model.Count}});
                }
                foreach (var group in detail.TagGroups)
                {
                    FlowWrapPanel? wrap = null;
                    foreach (var tag in group.Tags)
                    {
                        if (tag.SearchTerm is not {Length: >0} term) continue;
                        wrap ??= AddGroup(list, translate(group.Label));
                        var label = labels.GetValueOrDefault((group.Namespace, tag.Name)) ?? tag.Name;
                        var box = Chip(label, click: () => { if (!closed && model.Toggle(term)) Refresh(); });
                        wrap.Children.Add(box);
                        choices.Add((box, term, label));
                    }
                }
                Refresh();dialog.Content=new ScrollViewer{Content=list,MaxHeight=420};
                void Unload(object sender,RoutedEventArgs e){closed=true;dialog.Hide();}
                button.Unloaded+=Unload;
                ContentDialogResult result;
                try {result=await dialog.ShowAsync();} finally{button.Unloaded-=Unload;}
                if(!closed&&button.IsLoaded&&model.Result(result==ContentDialogResult.Primary) is {} query)
                    search(detail.Item.Source,query.Keyword,query.Filters);
            }catch(System.Runtime.InteropServices.COMException) when(!button.IsLoaded){ }
            finally{button.IsEnabled=true;}
        };
        return button;
    }
}
