using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class SiteReview
{
    // 局部内容保留原站入口，实际验证、分区同步和撤销与列表失败按钮共用同一流程。
    public static async Task<bool> ShowAsync(Grid host, MainWindow window, SiteVerification verification, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (!host.IsLoaded || window.IsGated || window.HasVerification) return false;
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(token, verification.Session);
        var answer = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var visit = ParkKit.PrimaryButton(L.Tr("打开原站"));
        var cancel = ParkKit.TonalButton(L.Tr("取消"));
        var panel = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8,
            VerticalAlignment = VerticalAlignment.Top, Background = ParkTheme.Current.Workspace };
        panel.Children.Add(new TextBlock { Text = verification.Page.IdnHost, VerticalAlignment = VerticalAlignment.Center });
        panel.Children.Add(visit);
        panel.Children.Add(cancel);
        Grid.SetRowSpan(panel, Math.Max(1, host.RowDefinitions.Count));
        Grid.SetColumnSpan(panel, Math.Max(1, host.ColumnDefinitions.Count));
        host.Children.Add(panel);
        visit.Click += (_, _) => answer.TrySetResult(true);
        cancel.Click += (_, _) => answer.TrySetResult(false);
        void Stop() => lifetime.Cancel();
        void Left(object sender, RoutedEventArgs e) => Stop();
        host.Unloaded += Left;
        window.StopVerification += Stop;
        try
        {
            if (!await answer.Task.WaitAsync(lifetime.Token) || !host.IsLoaded || window.IsGated)
                return false;
            window.StopVerification -= Stop;
            panel.Visibility = Visibility.Collapsed;
            return await VerificationView.OpenAsync(window, verification, lifetime) && !lifetime.IsCancellationRequested &&
                host.IsLoaded && !window.IsGated;
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { return false; }
        finally
        {
            window.StopVerification -= Stop;
            host.Unloaded -= Left;
            host.Children.Remove(panel);
        }
    }
}
